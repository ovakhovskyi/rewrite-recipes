package io.github.arazei.rewrite.recipes.migration.boot4;

import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.maven.tree.ResolvedPom;
import org.openrewrite.maven.tree.Scope;
import org.openrewrite.xml.AddToTagVisitor;
import org.openrewrite.xml.ChangeTagValueVisitor;
import org.openrewrite.xml.RemoveContentVisitor;
import org.openrewrite.xml.tree.Xml;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

record MavenJarDependency(String groupId, String artifactId) {
    boolean matches(ResolvedDependency dependency) {
        return groupId.equals(dependency.getGroupId()) && artifactId.equals(dependency.getArtifactId())
                && "jar".equals(dependency.getType())
                && (dependency.getClassifier() == null || dependency.getClassifier().isEmpty());
    }

    Xml.Tag declaration(List<Xml.Tag> dependencies, ResolvedPom pom) {
        return dependencies.stream()
                .filter(tag -> groupId.equals(value(tag, "groupId", "", pom))
                        && artifactId.equals(value(tag, "artifactId", "", pom))
                        && "jar".equals(value(tag, "type", "jar", pom))
                        && "".equals(value(tag, "classifier", "", pom)))
                .findFirst().orElse(null);
    }

    String managedVersion(ResolvedPom pom) {
        return pom.getManagedVersion(groupId, artifactId, "jar", null);
    }

    Scope managedScope(ResolvedPom pom) {
        return Objects.requireNonNullElse(pom.getManagedScope(groupId, artifactId, "jar", null), Scope.Compile);
    }

    String version(Xml.Tag tag, ResolvedPom pom) {
        return value(tag, "version", managedVersion(pom), pom);
    }

    Scope scope(Xml.Tag tag, ResolvedPom pom) {
        return tag.getChild("scope").isEmpty() ? managedScope(pom) : Scope.fromName(value(tag, "scope", "", pom));
    }

    String resolvedVersion(MavenResolutionResult model, Scope scope) {
        return model.findDependencies(this::matches, scope).stream()
                .map(ResolvedDependency::getVersion).findFirst().orElse(null);
    }

    Xml.Document declare(Xml.Document document, Xml.Tag declaration, String version, Scope scope,
                         Cursor parent, ExecutionContext ctx) {
        var pom = document.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow().getPom();
        String scopeName = scope.name().toLowerCase(Locale.ROOT);
        boolean managed = version.equals(managedVersion(pom));
        if (declaration == null) {
            String dependency = """
                    <dependency>
                        <groupId>%s</groupId>
                        <artifactId>%s</artifactId>
                    %s%s</dependency>""".formatted(groupId, artifactId,
                    managed ? "" : "    <version>" + version + "</version>\n",
                    scope == managedScope(pom) ? "" : "    <scope>" + scopeName + "</scope>\n");
            return (Xml.Document) MavenPomModels.addDependency(document.getRoot(), dependency)
                    .visitNonNull(document, ctx, parent);
        }

        boolean relocated = !artifactId.equals(value(declaration, "artifactId", "", pom));
        Xml.Document updated = document;
        if (relocated) {
            updated = setValue(updated, declaration, "artifactId", artifactId, parent, ctx);
        }
        if (relocated || !version.equals(version(declaration, pom))) {
            var oldVersion = declaration.getChild("version").orElse(null);
            if (managed && oldVersion != null) {
                updated = (Xml.Document) new RemoveContentVisitor<ExecutionContext>(oldVersion, false, false)
                        .visitNonNull(updated, ctx, parent);
            } else if (!managed) {
                updated = setValue(updated, declaration, "version", version, parent, ctx);
            }
        }
        if (scope != scope(declaration, pom)) {
            updated = setValue(updated, declaration, "scope", scopeName, parent, ctx);
        }
        return updated;
    }

    private static Xml.Document setValue(Xml.Document document, Xml.Tag tag, String childName, String value,
                                         Cursor parent, ExecutionContext ctx) {
        var child = tag.getChild(childName).orElse(null);
        if (child != null) {
            return (Xml.Document) new ChangeTagValueVisitor<ExecutionContext>(child, value).visitNonNull(document, ctx, parent);
        }
        return (Xml.Document) new AddToTagVisitor<ExecutionContext>(tag, Xml.Tag.build("<" + childName + "/>").withValue(value))
                .visitNonNull(document, ctx, parent);
    }

    static String value(Xml.Tag tag, String childName, String fallback, ResolvedPom pom) {
        String value = tag.getChildValue(childName).map(String::strip).orElse(fallback);
        return value == null ? null : pom.getValue(value);
    }
}
