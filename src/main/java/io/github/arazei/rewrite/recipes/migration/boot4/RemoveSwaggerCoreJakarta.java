package io.github.arazei.rewrite.recipes.migration.boot4;

import org.openrewrite.ExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.maven.MavenIsoVisitor;
import org.openrewrite.maven.RemoveDependency;
import org.openrewrite.maven.RemoveManagedDependency;
import org.openrewrite.xml.tree.Xml;

public final class RemoveSwaggerCoreJakarta extends Recipe {
    private static final String GROUP_ID = "io.swagger.core.v3";
    private static final String ARTIFACT_ID = "swagger-core-jakarta";

    @Override
    public String getDisplayName() {
        return "Remove direct and managed Swagger Core Jakarta declarations";
    }

    @Override
    public String getDescription() {
        return "Remove direct and managed declarations so unused version properties can be detected on the next cycle.";
    }

    @Override
    public boolean causesAnotherCycle() {
        // The unused-properties scanner must see the POMs after both removals.
        return true;
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return new MavenIsoVisitor<ExecutionContext>() {
            @Override
            public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                doAfterVisit(new RemoveDependency(GROUP_ID, ARTIFACT_ID, null).getVisitor());
                doAfterVisit(new RemoveManagedDependency(GROUP_ID, ARTIFACT_ID, null).getVisitor());
                return document;
            }
        };
    }
}
