package io.github.arazei.rewrite.recipes.migration.boot4;

import org.openrewrite.ExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.maven.AddDependencyVisitor;
import org.openrewrite.maven.ChangeDependencyGroupIdAndArtifactId;
import org.openrewrite.maven.ChangeDependencyScope;
import org.openrewrite.maven.ExcludeDependency;
import org.openrewrite.maven.MavenIsoVisitor;
import org.openrewrite.maven.RemoveDependency;
import org.openrewrite.maven.UpdateMavenModel;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.maven.tree.Scope;
import org.openrewrite.xml.tree.Xml;

import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public final class MigrateResilience4jSpringBoot4 extends Recipe {
    private static final String GROUP = "io.github.resilience4j";
    private static final String BOOT3 = "resilience4j-spring-boot3";
    private static final String BOOT4 = "resilience4j-spring-boot4";
    private static final String BOOT4_VERSION = "2.4.0";
    private static final List<Scope> CLASSPATHS = List.of(Scope.Compile, Scope.Runtime, Scope.Provided, Scope.Test);

    @Override
    public String getDisplayName() {
        return "Migrate Resilience4j to Spring Boot 4";
    }

    @Override
    public String getDescription() {
        return "Replace the Resilience4j Spring Boot 3 integration with the Spring Boot 4 integration and exclude remaining transitive paths to the old artifact.";
    }

    @Override
    public boolean causesAnotherCycle() {
        return true;
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return new MavenIsoVisitor<ExecutionContext>() {
            @Override
            public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                var legacyScopes = classpaths(document, BOOT3);
                if (legacyScopes.isEmpty()) {
                    return document;
                }

                var replacementScopes = classpaths(document, BOOT4);
                boolean directReplacement = getResolutionResult().findDependencies(GROUP, BOOT4, null).stream()
                        .anyMatch(ResolvedDependency::isDirect);
                Xml.Document migrated = document;
                if (directReplacement || replacementScopes.containsAll(legacyScopes)) {
                    if (!replacementScopes.containsAll(legacyScopes)) {
                        replacementScopes.addAll(legacyScopes);
                        migrated = apply(new ChangeDependencyScope(GROUP, BOOT4, dependencyScope(replacementScopes)), migrated, ctx);
                        if (migrated != document) {
                            migrated = (Xml.Document) new UpdateMavenModel<>().visitNonNull(migrated, ctx, getCursor().getParentOrThrow());
                        }
                    }
                    migrated = apply(new RemoveDependency(GROUP, BOOT3, null), migrated, ctx);
                } else {
                    migrated = apply(new ChangeDependencyGroupIdAndArtifactId(GROUP, BOOT3, GROUP, BOOT4,
                            BOOT4_VERSION, null, false, false), migrated, ctx);
                }

                if (!directReplacement && !classpaths(migrated, BOOT4).containsAll(legacyScopes)) {
                    migrated = (Xml.Document) new AddDependencyVisitor(GROUP, BOOT4, BOOT4_VERSION, null, dependencyScope(legacyScopes),
                            null, null, null, null, null).visitNonNull(migrated, ctx, getCursor().getParentOrThrow());
                }

                // Resolving after replacement exposes paths previously hidden by the direct Boot 3 dependency.
                Xml.Document excluded = apply(new ExcludeDependency(GROUP, BOOT3, null), migrated, ctx);
                return classpaths(excluded, BOOT3).isEmpty() && classpaths(excluded, BOOT4).containsAll(legacyScopes) ?
                        excluded : document;
            }

            private Xml.Document apply(Recipe recipe, Xml.Document document, ExecutionContext ctx) {
                return (Xml.Document) recipe.getVisitor().visitNonNull(document, ctx, getCursor().getParentOrThrow());
            }
        };
    }

    private static EnumSet<Scope> classpaths(Xml.Document document, String artifactId) {
        var maven = document.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
        var scopes = EnumSet.noneOf(Scope.class);
        for (Scope scope : CLASSPATHS) {
            if (!maven.findDependencies(GROUP, artifactId, scope).isEmpty()) {
                scopes.add(scope);
            }
        }
        return scopes;
    }

    private static String dependencyScope(Set<Scope> classpaths) {
        return CLASSPATHS.stream().filter(classpaths::contains).findFirst().orElseThrow().name().toLowerCase(Locale.ROOT);
    }
}
